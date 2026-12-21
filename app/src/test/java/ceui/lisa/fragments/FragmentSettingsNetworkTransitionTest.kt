package ceui.lisa.fragments

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.RelativeLayout
import androidx.appcompat.widget.SwitchCompat
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.pixiv.testing.HiltRobolectricTestApplication
import ceui.pixiv.testing.HiltTestHostActivity
import com.hjq.toast.Toaster
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * 回归测试（issue #1448）：
 * 「开启直连」与「安全 DNS」两级开关在短时间内连续关闭时，不能因嵌套 TransitionManager
 * sceneRoot 取消父级 Fade(OUT) 而把 useSecureDnsGroup / manageSecureDnsRela 滞留在 VISIBLE，
 * 且直连关闭后退场期间不得继续响应安全 DNS 及其管理入口的点击。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = HiltRobolectricTestApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class FragmentSettingsNetworkTransitionTest {

    private var previousSettings: Settings? = null
    private var previousPreferences: SharedPreferences? = null
    private var previousContext: Context? = null
    private var hostController: ActivityController<HiltTestHostActivity>? = null

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        Toaster.init(app)
        previousSettings = Shaft.sSettings
        previousPreferences = Shaft.sPreferences
        previousContext = Shaft.getContext()
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", app)
        Shaft.sPreferences = app.getSharedPreferences("settings-network-transition-test", Context.MODE_PRIVATE)
        Shaft.sSettings = Settings().apply {
            isDirectConnect = true
            isUseSecureDns = true
            isTryEch = false
        }
    }

    @After
    fun tearDown() {
        hostController?.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        Shaft.sSettings = previousSettings
        Shaft.sPreferences = previousPreferences
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", previousContext)
    }

    @Test
    fun `turning off direct connect immediately disables secure dns rows and finishes gone`() {
        val fragment = mountFragment()
        val root = fragment.requireView()
        val autoDns = root.findViewById<SwitchCompat>(R.id.auto_dns)
        val useSecureDnsGroup = root.findViewById<LinearLayout>(R.id.use_secure_dns_group)
        val useSecureDnsRela = root.findViewById<RelativeLayout>(R.id.use_secure_dns_rela)
        val useSecureDns = root.findViewById<SwitchCompat>(R.id.use_secure_dns)
        val manageSecureDnsRela = root.findViewById<RelativeLayout>(R.id.manage_secure_dns_rela)
        val tryEchRela = root.findViewById<RelativeLayout>(R.id.try_ech_rela)
        val tryEch = root.findViewById<SwitchCompat>(R.id.try_ech)

        assertEquals(View.VISIBLE, useSecureDnsGroup.visibility)
        assertEquals(View.VISIBLE, manageSecureDnsRela.visibility)
        assertTrue(useSecureDns.isEnabled)
        assertTrue(useSecureDnsRela.isEnabled)
        assertTrue(manageSecureDnsRela.isEnabled)
        assertTrue(tryEchRela.isEnabled)
        assertTrue(tryEch.isEnabled)

        autoDns.performClick()
        triggerLayoutAndPreDraw(root)
        // Fade(OUT) 已启动，视图仍短暂保持 VISIBLE，此时必须立即禁止交互
        assertEquals(View.VISIBLE, useSecureDnsGroup.visibility)
        assertFalse(useSecureDns.isEnabled)
        assertFalse(useSecureDnsRela.isEnabled)
        assertFalse(manageSecureDnsRela.isEnabled)
        assertFalse(tryEchRela.isEnabled)
        assertFalse(tryEch.isEnabled)
        dispatchTap(useSecureDnsRela)
        dispatchTap(useSecureDns)
        dispatchTap(tryEchRela)
        assertTrue("Direct-connect off must not let user toggle fading secure DNS", Shaft.sSettings.isUseSecureDns)
        assertFalse("Direct-connect off must not let user toggle fading Try ECH", Shaft.sSettings.isTryEch)

        advanceFrames(1200L)
        assertEquals(View.GONE, useSecureDnsGroup.visibility)
    }

    @Test
    fun `toggling secure dns mid direct-connect fade-out does not strand group visible`() {
        val fragment = mountFragment()
        val root = fragment.requireView()
        val autoDns = root.findViewById<SwitchCompat>(R.id.auto_dns)
        val useSecureDnsGroup = root.findViewById<LinearLayout>(R.id.use_secure_dns_group)
        val useSecureDns = root.findViewById<SwitchCompat>(R.id.use_secure_dns)
        val manageSecureDnsRela = root.findViewById<RelativeLayout>(R.id.manage_secure_dns_rela)

        // 先关闭直连，进入 AutoTransition 的 Fade(OUT) 阶段
        autoDns.performClick()
        triggerLayoutAndPreDraw(root)
        // Fade(OUT) 已启动：Visibility.onDisappear 把 useSecureDnsGroup 临时保持在 VISIBLE
        assertEquals(View.VISIBLE, useSecureDnsGroup.visibility)

        // 即使绕过触摸拦截直接触发安全 DNS 关闭（覆盖同帧/程序触发路径），
        // 统一外层 sceneRoot 后也不会取消外层 Fade(OUT) 造成视图滞留 VISIBLE
        useSecureDns.isChecked = false
        triggerLayoutAndPreDraw(root)
        advanceFrames(1500L)

        assertEquals(View.GONE, useSecureDnsGroup.visibility)
        assertEquals(View.GONE, manageSecureDnsRela.visibility)
    }

    @Test
    fun `closing secure dns then immediately closing direct connect does not strand manage row visible`() {
        val fragment = mountFragment()
        val root = fragment.requireView()
        val autoDns = root.findViewById<SwitchCompat>(R.id.auto_dns)
        val useSecureDnsGroup = root.findViewById<LinearLayout>(R.id.use_secure_dns_group)
        val useSecureDns = root.findViewById<SwitchCompat>(R.id.use_secure_dns)
        val manageSecureDnsRela = root.findViewById<RelativeLayout>(R.id.manage_secure_dns_rela)

        // 反向连点：先关安全 DNS，在 manageSecureDnsRela 淡出期间立刻关直连
        useSecureDns.performClick()
        triggerLayoutAndPreDraw(root)
        assertEquals(View.VISIBLE, manageSecureDnsRela.visibility)
        autoDns.performClick()
        triggerLayoutAndPreDraw(root)
        advanceFrames(1500L)

        assertEquals(View.GONE, useSecureDnsGroup.visibility)
        assertEquals(View.GONE, manageSecureDnsRela.visibility)

        // 重新打开直连后，安全 DNS 仍为关闭，管理入口必须保持 GONE 且不可滞留
        autoDns.performClick()
        triggerLayoutAndPreDraw(root)
        advanceFrames(1500L)

        assertEquals(View.VISIBLE, useSecureDnsGroup.visibility)
        assertTrue(useSecureDns.isEnabled)
        assertEquals(View.GONE, manageSecureDnsRela.visibility)
        assertFalse(manageSecureDnsRela.isEnabled)
    }

    private fun mountFragment(): FragmentSettingsNetwork {
        val controller = Robolectric.buildActivity(HiltTestHostActivity::class.java)
        hostController = controller
        controller.get().setTheme(R.style.AppTheme)
        controller.create().start().resume().visible()
        val activity = controller.get()
        val fragment = FragmentSettingsNetwork()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "network_settings")
            .commitNow()
        val root = fragment.requireView()
        val widthSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(2352, View.MeasureSpec.EXACTLY)
        root.measure(widthSpec, heightSpec)
        root.layout(0, 0, 1080, 2352)
        shadowOf(Looper.getMainLooper()).idle()
        return fragment
    }

    private fun triggerLayoutAndPreDraw(root: View) {
        val widthSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(2352, View.MeasureSpec.EXACTLY)
        root.measure(widthSpec, heightSpec)
        root.layout(0, 0, 1080, 2352)
        root.viewTreeObserver.dispatchOnPreDraw()
    }

    private fun advanceFrames(totalMillis: Long) {
        val step = 16L
        var elapsed = 0L
        while (elapsed < totalMillis) {
            val delta = minOf(step, totalMillis - elapsed)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(delta))
            elapsed += delta
        }
    }

    private fun dispatchTap(view: View) {
        val now = SystemClock.uptimeMillis()
        val x = view.width / 2f
        val y = view.height / 2f
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 10, MotionEvent.ACTION_UP, x, y, 0)
        try {
            view.dispatchTouchEvent(down)
            view.dispatchTouchEvent(up)
        } finally {
            down.recycle()
            up.recycle()
        }
    }
}
