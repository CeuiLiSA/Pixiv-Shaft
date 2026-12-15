package ceui.pixiv.witstudio.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WitMotionCurvesTest {

    @Test
    fun smoothstep_hasZeroSlopeEndpointsAndMonotonicInterior() {
        assertEquals(0f, WitMotionCurves.smoothstep(-0.2f), 0.0001f)
        assertEquals(0f, WitMotionCurves.smoothstep(0f), 0.0001f)
        assertEquals(0.5f, WitMotionCurves.smoothstep(0.5f), 0.0001f)
        assertEquals(1f, WitMotionCurves.smoothstep(1f), 0.0001f)
        assertEquals(1f, WitMotionCurves.smoothstep(1.3f), 0.0001f)

        var prev = -1f
        for (i in 0..20) {
            val cur = WitMotionCurves.smoothstep(i / 20f)
            assertTrue("smoothstep must be monotonically non-decreasing", cur >= prev)
            prev = cur
        }
    }

    @Test
    fun staggerCurves_cascadeInOrderAndSettleCleanly() {
        val a0 = WitMotionCurves.staggerAlpha(0.35f, slot = 0)
        val a2 = WitMotionCurves.staggerAlpha(0.35f, slot = 2)
        val a5 = WitMotionCurves.staggerAlpha(0.35f, slot = 5)
        assertTrue("Slot 0 ($a0) should lead slot 2 ($a2) and slot 5 ($a5)", a0 > a2 && a2 > a5)

        val o0 = WitMotionCurves.staggerOffsetFactor(0.40f, slot = 0)
        val o4 = WitMotionCurves.staggerOffsetFactor(0.40f, slot = 4)
        assertTrue("Earlier slot ($o0) should be closer to rest than later slot ($o4)", o0 < o4)

        for (slot in 0..7) {
            assertEquals(1f, WitMotionCurves.staggerAlpha(1f, slot = slot), 0.0001f)
            assertEquals(0f, WitMotionCurves.staggerOffsetFactor(1f, slot = slot), 0.0001f)
            assertEquals(1f, WitMotionCurves.staggerOffsetFactor(0f, slot = slot), 0.0001f)
        }
    }

    @Test
    fun predictiveBackScrub_isMonotonicAndBounded() {
        assertEquals(1f, WitMotionCurves.predictiveBackScrubProgress(0f), 0.0001f)
        assertEquals(0.44f, WitMotionCurves.predictiveBackScrubProgress(1f), 0.0001f)
        var prev = 1.1f
        for (step in 0..10) {
            val cur = WitMotionCurves.predictiveBackScrubProgress(step / 10f)
            assertTrue("predictiveBackScrubProgress must strictly decrease", cur < prev)
            prev = cur
        }
    }

    @Test
    fun morphOptics_areZeroAtRestEndpoints() {
        assertEquals(0f, WitMotionCurves.focusAuraAlpha(0f, entering = true, isDark = false), 0.0001f)
        assertEquals(0f, WitMotionCurves.focusAuraAlpha(1f, entering = true, isDark = false), 0.0001f)
        assertTrue(WitMotionCurves.focusAuraAlpha(0.6f, entering = true, isDark = true) > 0.1f)
        assertEquals(0f, WitMotionCurves.focusAuraAlpha(0.6f, entering = false, isDark = true), 0.0001f)

        assertTrue(WitMotionCurves.sheenProgress(0f, entering = true) < 0f)
        assertTrue(WitMotionCurves.sheenProgress(1f, entering = true) < 0f)
        assertEquals(1f, WitMotionCurves.strokeBreathFactor(0f), 0.0001f)
        assertEquals(1f, WitMotionCurves.strokeBreathFactor(1f), 0.0001f)
    }

    @Test
    fun springPresets_stayInSanePhysicalBounds() {
        val presets = listOf(
            WitMotionCurves.ENTER_STIFFNESS to WitMotionCurves.ENTER_DAMPING,
            WitMotionCurves.EXIT_STIFFNESS to WitMotionCurves.EXIT_DAMPING,
            WitMotionCurves.REVEAL_STIFFNESS to WitMotionCurves.REVEAL_DAMPING,
            WitMotionCurves.SHEET_STIFFNESS to WitMotionCurves.SHEET_DAMPING,
            WitMotionCurves.DIALOG_STIFFNESS to WitMotionCurves.DIALOG_DAMPING,
            WitMotionCurves.PILL_STIFFNESS to WitMotionCurves.PILL_DAMPING,
        )
        for ((stiffness, damping) in presets) {
            assertTrue("Stiffness $stiffness should be responsive", stiffness in 250f..700f)
            assertTrue("Damping $damping should avoid sloppy oscillation", damping in 0.80f..1.0f)
        }
    }
}
