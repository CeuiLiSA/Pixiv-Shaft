package ceui.pixiv.witstudio.widget

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WitSegmentedControlPhysicsTest {

    @Test
    fun tapGlideStretchesAsymmetricallyMidFlightAndSettlesExactly() {
        val density = 3f
        val seg0Left = 9f
        val seg0Right = 189f // 60dp wide
        val seg2Left = 369f
        val seg2Right = 519f // 50dp wide
        val baseTop = 9f
        val baseBottom = 93f // 28dp tall

        val physics = WitSegmentedControl.ThumbPhysics()
        physics.snapTo(seg0Left, seg0Right)
        physics.pressed = true
        physics.setTarget(seg2Left, seg2Right)

        val startW = seg0Right - seg0Left
        val endW = seg2Right - seg2Left
        var peakWidth = 0f
        var peakLift = 0f
        var released = false
        var settledFrame = -1

        val dt = 1f / 120f
        for (frame in 1..140) {
            if (!released && frame >= 15) { // ~125ms quick tap release
                physics.pressed = false
                released = true
            }
            val running = physics.step(dt, density)
            val geom = physics.evaluateGeometry(baseTop, baseBottom, density)
            val w = geom.right - geom.left
            val h = geom.bottom - geom.top
            assertTrue("Pill must never invert (left=${geom.left}, right=${geom.right})", w >= h * 0.99f)
            if (w > peakWidth) peakWidth = w
            if (geom.lift > peakLift) peakLift = geom.lift
            if (!running && settledFrame < 0) {
                settledFrame = frame
                break
            }
        }

        assertTrue(
            "Expected asymmetric liquid stretch wider than both endpoints (peak=$peakWidth, max=${maxOf(startW, endW)})",
            peakWidth > maxOf(startW, endW) + 8f * density,
        )
        assertTrue("Expected tactile press lift bloom (>0.55), got $peakLift", peakLift > 0.55f)
        assertTrue("Expected spring to settle within ~1.1s, settledFrame=$settledFrame", settledFrame in 1..135)

        val finalGeom = physics.evaluateGeometry(baseTop, baseBottom, density)
        assertEquals(seg2Left, finalGeom.left, 0.5f)
        assertEquals(seg2Right, finalGeom.right, 0.5f)
        assertEquals(baseTop, finalGeom.top, 0.5f)
        assertEquals(baseBottom, finalGeom.bottom, 0.5f)
        assertEquals(1f, finalGeom.trackScaleX, 0.002f)
        assertEquals(0f, finalGeom.trackShiftX, 0.5f)
    }

    @Test
    fun midFlightReversalIsContinuousAndNeverInvertsEdges() {
        val density = 3f
        val physics = WitSegmentedControl.ThumbPhysics()
        physics.snapTo(10f, 190f)
        physics.setTarget(380f, 520f)

        val dt = 1f / 120f
        // Advance ~65ms into flight where leading edge has pulled far ahead
        repeat(8) { physics.step(dt, density) }
        val beforeLeft = physics.leftEdge.value
        val beforeRight = physics.rightEdge.value

        // Reverse sharply back to segment 0 mid-flight
        physics.setTarget(10f, 190f)
        physics.step(dt, density)
        val afterLeft = physics.leftEdge.value
        val afterRight = physics.rightEdge.value

        // C1 continuity: single 8.3ms step cannot teleport edges
        assertTrue("Left edge jumped discontinuously", abs(afterLeft - beforeLeft) < 40f * density)
        assertTrue("Right edge jumped discontinuously", abs(afterRight - beforeRight) < 40f * density)

        var settled = false
        for (i in 1..180) {
            val running = physics.step(dt, density)
            val geom = physics.evaluateGeometry(9f, 93f, density)
            assertTrue("Width must remain valid stadium during reversal", geom.right - geom.left >= geom.bottom - geom.top - 0.5f)
            if (!running) {
                settled = true
                break
            }
        }
        assertTrue("Reversal must settle cleanly", settled)
        assertEquals(10f, physics.leftEdge.value, 0.5f)
        assertEquals(190f, physics.rightEdge.value, 0.5f)
    }

    @Test
    fun variableWidthInterpolationAndNearestSegmentWorkInLtrAndRtl() {
        // LTR: wide "插画/漫画" (80dp) then narrow "小说" (48dp)
        val ltr = listOf(
            WitSegmentedControl.SegmentBounds(0f, 240f),
            WitSegmentedControl.SegmentBounds(240f, 384f),
        )
        assertEquals(0, WitSegmentedControl.nearestSegmentIndex(ltr, 50f))
        assertEquals(1, WitSegmentedControl.nearestSegmentIndex(ltr, 310f))
        assertEquals(240f, WitSegmentedControl.interpolateWidthAt(ltr, ltr[0].center), 0.5f)
        assertEquals(144f, WitSegmentedControl.interpolateWidthAt(ltr, ltr[1].center), 0.5f)
        val midX = (ltr[0].center + ltr[1].center) * 0.5f
        assertEquals(192f, WitSegmentedControl.interpolateWidthAt(ltr, midX), 1f)

        // RTL: index 0 is on the RIGHT, index 1 is on the LEFT
        val rtl = listOf(
            WitSegmentedControl.SegmentBounds(144f, 384f),
            WitSegmentedControl.SegmentBounds(0f, 144f),
        )
        assertEquals(0, WitSegmentedControl.nearestSegmentIndex(rtl, 300f))
        assertEquals(1, WitSegmentedControl.nearestSegmentIndex(rtl, 60f))
        assertEquals(240f, WitSegmentedControl.interpolateWidthAt(rtl, rtl[0].center), 0.5f)
        assertEquals(144f, WitSegmentedControl.interpolateWidthAt(rtl, rtl[1].center), 0.5f)
        val rtlMidX = (rtl[0].center + rtl[1].center) * 0.5f
        assertEquals(192f, WitSegmentedControl.interpolateWidthAt(rtl, rtlMidX), 1f)
    }

    @Test
    fun edgeOverDragCompressesWallAndStaysBoundedInsideTrack() {
        val density = 3f
        val minCx = 100f
        val maxCx = 400f

        val inside = WitSegmentedControl.computeEdgeOverDrag(250f, minCx, maxCx, density)
        assertEquals(250f, inside.targetCenterX, 0.01f)
        assertEquals(0f, inside.wallSquish, 0.001f)

        val farLeft = WitSegmentedControl.computeEdgeOverDrag(minCx - 300f * density, minCx, maxCx, density)
        assertTrue("Over-drag shift must be negative on left edge", farLeft.overShiftPx < 0f)
        assertTrue(
            "Over-drag must remain bounded within MAX_OVER_TRAVEL_DP",
            abs(farLeft.overShiftPx) <= WitSegmentedControl.MAX_OVER_TRAVEL_DP * density + 0.01f,
        )
        assertTrue("Wall squish must activate strongly on far over-drag", farLeft.wallSquish in 0.8f..1.0f)

        // Step physics under wall squish and verify width squashes & height bulges, then rebounds cleanly
        val physics = WitSegmentedControl.ThumbPhysics()
        physics.snapTo(20f, 180f)
        physics.pressed = true
        physics.dragging = true
        physics.targetWallSquish = farLeft.wallSquish
        physics.targetTrackShiftX = -WitSegmentedControl.TRACK_PULL_MAX_DP * density * farLeft.wallSquish

        val dt = 1f / 120f
        repeat(30) { physics.step(dt, density) }
        val squished = physics.evaluateGeometry(9f, 93f, density)
        assertTrue("Track should pull softly left under left over-drag", squished.trackShiftX < -2f)

        // Release and settle
        physics.pressed = false
        physics.dragging = false
        physics.targetWallSquish = 0f
        physics.targetTrackShiftX = 0f
        var settled = false
        for (i in 1..160) {
            if (!physics.step(dt, density)) {
                settled = true
                break
            }
        }
        assertTrue(settled)
        val rest = physics.evaluateGeometry(9f, 93f, density)
        assertEquals(0f, rest.trackShiftX, 0.3f)
        assertEquals(1f, rest.trackScaleX, 0.002f)
        assertFalse(physics.pressed)
    }
}
