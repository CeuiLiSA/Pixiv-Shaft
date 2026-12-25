package ceui.pixiv.utils

import android.app.Activity
import android.os.Looper
import android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
import android.os.VibrationEffect.Composition.PRIMITIVE_THUD
import android.os.VibrationEffect.Composition.PRIMITIVE_TICK
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import ceui.pixiv.witstudio.haptic.WitHaptics
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowVibrator

/** 收藏 / 关注的两段触感：马达实际收到的原语、强弱次序与连点时的作废规则。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class ToggleHapticTest {

    private lateinit var view: View
    private lateinit var motor: ShadowVibrator

    @Before
    fun setUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        view = View(activity).also(activity::setContentView)
        val vibrator: Vibrator = activity.getSystemService(VibratorManager::class.java).defaultVibrator
        motor = shadowOf(vibrator)
        motor.setHasVibrator(true)
        motor.setSupportedPrimitives(listOf(PRIMITIVE_CLICK, PRIMITIVE_TICK, PRIMITIVE_THUD))
        // Pixel 8 上报的真实时长
        motor.setPrimitiveDurations(PRIMITIVE_CLICK, 26)
        motor.setPrimitiveDurations(PRIMITIVE_TICK, 5)
        motor.setPrimitiveDurations(PRIMITIVE_THUD, 300)
    }

    @After
    fun tearDown() {
        WitHaptics.configure(press = true)
    }

    @Test
    fun `收藏先重按再轻弹，且第一拍播完才起第二拍`() {
        playToggleHaptic(view, true)
        assertLastBeat(PRIMITIVE_CLICK, 0.80f)

        advance(BEAT_INTERVAL_MS - 1)
        assertLastBeat(PRIMITIVE_CLICK, 0.80f)
        advance(1)
        assertLastBeat(PRIMITIVE_TICK, 0.34f)
    }

    @Test
    fun `取消同样是两段，但整体轻一档`() {
        playToggleHaptic(view, false)
        assertLastBeat(PRIMITIVE_CLICK, 0.36f)
        advance(BEAT_INTERVAL_MS)
        assertLastBeat(PRIMITIVE_TICK, 0.22f)
    }

    @Test
    fun `连点时上一次的松手拍作废，不截断新的按下拍`() {
        playToggleHaptic(view, true)
        advance(100)
        playToggleHaptic(view, false)
        advance(BEAT_INTERVAL_MS - 1)
        assertLastBeat(PRIMITIVE_CLICK, 0.36f)
        advance(1)
        assertLastBeat(PRIMITIVE_TICK, 0.22f)
    }

    @Test
    fun `关闭收藏与关注触感后马达不响应`() {
        WitHaptics.configure(press = false)
        playToggleHaptic(view, true)
        playToggleHaptic(view, false)
        advance(500)
        assertTrue(motor.primitiveSegmentsInPrimitiveEffects.isNullOrEmpty())
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun assertLastBeat(primitive: Int, scale: Float) {
        val beat = motor.primitiveSegmentsInPrimitiveEffects.single()
        assertEquals(primitive, beat.id)
        assertEquals(scale, beat.scale, 0.001f)
    }

    private companion object {
        /** CLICK 26ms + HAL 起停 38ms + 净空隙 110ms。 */
        const val BEAT_INTERVAL_MS = 174L
    }
}
