package ceui.pixiv.witstudio.widget

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WitDockMotionAndScrubTest {

    @Test
    fun `dock motion interpolator is bounded, monotonic, and near-critically damped`() {
        assertEquals(0f, WitDockMotionInterpolator.getInterpolation(0f), 0f)
        assertEquals(1f, WitDockMotionInterpolator.getInterpolation(1f), 0f)
        assertEquals(0f, WitDockMotionInterpolator.getInterpolation(-0.5f), 0f)
        assertEquals(1f, WitDockMotionInterpolator.getInterpolation(1.5f), 0f)
        assertEquals(0f, WitDockMotionInterpolator.getInterpolation(Float.NaN), 0f)

        var prev = 0f
        for (i in 1..100) {
            val t = i / 100f
            val y = WitDockMotionInterpolator.getInterpolation(t)
            assertTrue("Output must be finite at t=$t", y.isFinite())
            assertTrue("Output must stay in [0, 1] at t=$t (was $y)", y in 0f..1f)
            assertTrue("Output must be monotonic at t=$t ($y < $prev)", y >= prev - 1e-6f)
            prev = y
        }

        // 起步快、尾段极轻柔收敛
        val early = WitDockMotionInterpolator.getInterpolation(0.25f)
        val late = WitDockMotionInterpolator.getInterpolation(0.80f)
        assertTrue("Expected fast launch at t=0.25, got $early", early > 0.60f)
        assertTrue("Expected near-settled tail at t=0.80, got $late", late > 0.97f)
    }

    @Test
    fun `horizontal nudge eases symmetrically and clamps to maxNudgePx`() {
        val maxNudge = 12f
        assertEquals(0f, WitActionBarScrub.computeHorizontalNudgePx(0f, 300f, maxNudge), 0f)
        assertEquals(0f, WitActionBarScrub.computeHorizontalNudgePx(Float.NaN, 300f, maxNudge), 0f)
        assertEquals(0f, WitActionBarScrub.computeHorizontalNudgePx(50f, 0f, maxNudge), 0f)

        val rightQuarter = WitActionBarScrub.computeHorizontalNudgePx(75f, 300f, maxNudge)
        val leftQuarter = WitActionBarScrub.computeHorizontalNudgePx(-75f, 300f, maxNudge)
        assertEquals(rightQuarter, -leftQuarter, 1e-5f)
        assertTrue("Quarter drag should ease faster than linear", rightQuarter > maxNudge * 0.25f)
        assertTrue("Quarter drag should remain strictly below cap", rightQuarter < maxNudge)

        val overRight = WitActionBarScrub.computeHorizontalNudgePx(1000f, 300f, maxNudge)
        val overLeft = WitActionBarScrub.computeHorizontalNudgePx(-1000f, 300f, maxNudge)
        assertEquals(maxNudge, overRight, 1e-5f)
        assertEquals(-maxNudge, overLeft, 1e-5f)
    }

    @Test
    fun `slot hit test picks exact slot or snaps to nearest center across gaps`() {
        val lefts = floatArrayOf(10f, 110f, 210f)
        val rights = floatArrayOf(90f, 190f, 290f)
        val centers = floatArrayOf(50f, 150f, 250f)

        assertEquals(0, WitActionBarScrub.hitTestSlotIndex(45f, lefts, rights, centers, 3))
        assertEquals(1, WitActionBarScrub.hitTestSlotIndex(150f, lefts, rights, centers, 3))
        assertEquals(2, WitActionBarScrub.hitTestSlotIndex(260f, lefts, rights, centers, 3))

        // 落在槽间缝隙与边缘内边距时吸附到最近中心
        assertEquals(0, WitActionBarScrub.hitTestSlotIndex(0f, lefts, rights, centers, 3))
        assertEquals(0, WitActionBarScrub.hitTestSlotIndex(96f, lefts, rights, centers, 3))
        assertEquals(1, WitActionBarScrub.hitTestSlotIndex(104f, lefts, rights, centers, 3))
        assertEquals(2, WitActionBarScrub.hitTestSlotIndex(320f, lefts, rights, centers, 3))

        assertEquals(-1, WitActionBarScrub.hitTestSlotIndex(50f, lefts, rights, centers, 0))
        assertEquals(-1, WitActionBarScrub.hitTestSlotIndex(Float.NaN, lefts, rights, centers, 3))
        assertTrue(abs(WitDockMotion.EXIT_SCALE - 0.72f) < 1e-5f)
    }
}
