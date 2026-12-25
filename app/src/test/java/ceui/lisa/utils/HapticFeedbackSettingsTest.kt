package ceui.lisa.utils

import android.os.Looper
import android.provider.Settings as SystemSettings
import android.view.View
import android.widget.FrameLayout
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.fragments.SettingsCatalog
import ceui.pixiv.utils.playToggleHaptic
import ceui.pixiv.witstudio.haptic.WitHaptics
import com.google.gson.Gson
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HapticFeedbackSettingsTest {

    private var previousSettings: Settings? = null

    @Before
    fun setUp() {
        previousSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        Shaft.applyHapticSettings(Shaft.sSettings)
    }

    @After
    fun tearDown() {
        Shaft.sSettings = previousSettings
        WitHaptics.configure(
            controls = true,
            gestures = true,
            contentSettled = true,
            outcomes = true,
            scrollEdge = true,
            press = true,
        )
    }

    @Test
    fun `旧版配置缺少新触感字段时反序列化保持默认全开并可同步到 WitHaptics`() {
        val legacy = Gson().fromJson("{\"scrollEdgeHapticEnable\":false}", Settings::class.java)

        assertTrue(legacy.isHapticControlsEnable)
        assertTrue(legacy.isHapticGesturesEnable)
        assertTrue(legacy.isHapticContentSettledEnable)
        assertTrue(legacy.isHapticOutcomesEnable)
        assertFalse(legacy.isScrollEdgeHapticEnable)

        Shaft.applyHapticSettings(legacy)
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTROLS))
        assertFalse(WitHaptics.isChannelEnabled(WitHaptics.Channel.SCROLL_EDGE))
    }

    @Test
    fun `收藏与关注开关独立门控按压触感通道`() {
        val settings = Settings().apply { isLikeHapticEnable = false }

        Shaft.applyHapticSettings(settings)
        assertFalse(WitHaptics.isChannelEnabled(WitHaptics.Channel.PRESS))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTROLS))
    }

    @Test
    fun `prepareLongClick 仅临时屏蔽系统长按并在下一帧恢复，且不改写原本禁用的 View`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val container = FrameLayout(activity)
        val enabledView = View(activity).apply { isHapticFeedbackEnabled = true }
        val disabledView = View(activity).apply { isHapticFeedbackEnabled = false }
        container.addView(enabledView)
        container.addView(disabledView)
        activity.setContentView(container)

        WitHaptics.configure(controls = false)

        WitHaptics.prepareLongClick(enabledView)
        assertFalse(enabledView.isHapticFeedbackEnabled)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(enabledView.isHapticFeedbackEnabled)

        WitHaptics.prepareLongClick(disabledView)
        assertFalse(disabledView.isHapticFeedbackEnabled)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(disabledView.isHapticFeedbackEnabled)
    }

    @Test
    @Suppress("DEPRECATION")
    fun `API 28 关闭系统触感开关时 playToggleHaptic 不回落到 performHapticFeedback`() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        SystemSettings.System.putInt(
            activity.contentResolver,
            SystemSettings.System.HAPTIC_FEEDBACK_ENABLED,
            0,
        )
        var hapticCalls = 0
        val view = object : View(activity) {
            override fun performHapticFeedback(feedbackConstant: Int): Boolean {
                hapticCalls++
                return super.performHapticFeedback(feedbackConstant)
            }
        }
        activity.setContentView(view)

        playToggleHaptic(view, true)
        playToggleHaptic(view, false)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))

        assertTrue("系统触感关闭时不应触发 performHapticFeedback，实际调用 $hapticCalls 次", hapticCalls == 0)
    }

    @Test
    fun `设置搜索可命中触感反馈入口`() {
        val context = RuntimeEnvironment.getApplication()
        for (query in listOf("触感反馈", "震动", "关闭振动", "haptic")) {
            val hits = SettingsCatalog.search(context, query)
            assertTrue(
                "搜索 '$query' 应命中 haptic_feedback_rela",
                hits.any { it.rowId == R.id.haptic_feedback_rela && it.category === SettingsCatalog.APPEARANCE },
            )
        }
    }
}
