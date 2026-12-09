package ceui.pixiv.witstudio.haptic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HapticTrackersTest {

    @Test
    fun `ThresholdHapticState activates once, ignores hysteresis band jitter, and deactivates below band`() {
        val state = ThresholdHapticState(activateThreshold = 1.0f, deactivateThreshold = 0.84f)

        assertFalse(state.isActivated)
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(0.5f))
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(0.99f))

        // Crossing threshold activates once
        assertEquals(ThresholdHapticState.Transition.ACTIVATED, state.update(1.0f))
        assertTrue(state.isActivated)
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(1.25f))

        // Jitter inside hysteresis band (0.84, 1.0) must not emit events
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(0.95f))
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(0.85f))
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(1.05f))
        assertTrue(state.isActivated)

        // Dropping to or below deactivate threshold emits DEACTIVATED once
        assertEquals(ThresholdHapticState.Transition.DEACTIVATED, state.update(0.84f))
        assertFalse(state.isActivated)
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(0.2f))

        // Re-crossing activates again
        assertEquals(ThresholdHapticState.Transition.ACTIVATED, state.update(1.02f))
        assertTrue(state.isActivated)

        // Reset clears activation without firing deactivation
        state.reset()
        assertFalse(state.isActivated)
        assertEquals(ThresholdHapticState.Transition.NONE, state.update(0.0f))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ThresholdHapticState rejects non-positive activate threshold`() {
        ThresholdHapticState(activateThreshold = 0f, deactivateThreshold = 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `ThresholdHapticState rejects deactivate greater than activate`() {
        ThresholdHapticState(activateThreshold = 1f, deactivateThreshold = 1.1f)
    }

    @Test
    fun `RateLimitedTickGate throttles rapid bursts and allows bypass`() {
        val gate = RateLimitedTickGate(minIntervalMs = 30L)

        assertTrue(gate.tryAcquire(1000L))
        assertFalse(gate.tryAcquire(1010L))
        assertFalse(gate.tryAcquire(1029L))
        assertTrue(gate.tryAcquire(1030L))

        // Bypass fires immediately even within cooldown and resets timer
        assertTrue(gate.tryAcquire(1040L, bypassThrottle = true))
        assertFalse(gate.tryAcquire(1060L))
        assertTrue(gate.tryAcquire(1070L))

        gate.reset()
        assertTrue(gate.tryAcquire(1071L))
    }

    @Test
    fun `DiscreteStepHapticTracker emits ticks with throttling and bypasses throttle at boundaries`() {
        val tracker = DiscreteStepHapticTracker(minIntervalMs = 30L)
        tracker.reset(initialIndex = 5)

        // Same index is a no-op
        assertEquals(DiscreteStepHapticTracker.StepSignal.NONE, tracker.onStep(5, 0, 10, 100L))

        // Moving to neighbor emits TICK
        assertEquals(DiscreteStepHapticTracker.StepSignal.TICK, tracker.onStep(6, 0, 10, 100L))
        // Moving again inside throttle window is suppressed
        assertEquals(DiscreteStepHapticTracker.StepSignal.NONE, tracker.onStep(7, 0, 10, 110L))
        // Moving after window emits TICK
        assertEquals(DiscreteStepHapticTracker.StepSignal.TICK, tracker.onStep(8, 0, 10, 135L))

        // Hitting boundary immediately bypasses throttle
        assertEquals(DiscreteStepHapticTracker.StepSignal.BOUNDARY, tracker.onStep(10, 0, 10, 140L))
        // Staying at boundary does not repeat
        assertEquals(DiscreteStepHapticTracker.StepSignal.NONE, tracker.onStep(10, 0, 10, 200L))
        // Leaving and returning to lower boundary emits BOUNDARY
        assertEquals(DiscreteStepHapticTracker.StepSignal.TICK, tracker.onStep(5, 0, 10, 250L))
        assertEquals(DiscreteStepHapticTracker.StepSignal.BOUNDARY, tracker.onStep(0, 0, 10, 255L))
    }

    @Test
    fun `DiscreteStepHapticTracker quantize preserves exact endpoints and scales wide ranges`() {
        // Small range: 1:1 exact step mapping
        assertEquals(Triple(0, 0, 10), DiscreteStepHapticTracker.quantize(0, 0, 10, maxBuckets = 40))
        assertEquals(Triple(7, 0, 10), DiscreteStepHapticTracker.quantize(7, 0, 10, maxBuckets = 40))
        assertEquals(Triple(10, 0, 10), DiscreteStepHapticTracker.quantize(10, 0, 10, maxBuckets = 40))

        // Wide range (0..1000): exact endpoints, interior strictly inside 1..39 and monotonic
        assertEquals(Triple(0, 0, 40), DiscreteStepHapticTracker.quantize(0, 0, 1000, maxBuckets = 40))
        assertEquals(Triple(40, 0, 40), DiscreteStepHapticTracker.quantize(1000, 0, 1000, maxBuckets = 40))
        var prev = 0
        for (v in 1..999) {
            val (bucket, minB, maxB) = DiscreteStepHapticTracker.quantize(v, 0, 1000, maxBuckets = 40)
            assertEquals(0, minB)
            assertEquals(40, maxB)
            assertTrue("Interior bucket must stay in 1..39, got $bucket at v=$v", bucket in 1..39)
            assertTrue("Quantization must be monotonic at v=$v", bucket >= prev)
            prev = bucket
        }

        // Negative bipolar range (-100..100)
        assertEquals(Triple(0, 0, 32), DiscreteStepHapticTracker.quantize(-100, -100, 100, maxBuckets = 32))
        assertEquals(Triple(16, 0, 32), DiscreteStepHapticTracker.quantize(0, -100, 100, maxBuckets = 32))
        assertEquals(Triple(32, 0, 32), DiscreteStepHapticTracker.quantize(100, -100, 100, maxBuckets = 32))
    }

    @Test
    fun `VelocityImpactCurve is monotonic, symmetric, and bounded`() {
        val min = VelocityImpactCurve.MIN_INTENSITY
        val max = VelocityImpactCurve.MAX_INTENSITY

        assertEquals(min, VelocityImpactCurve.intensityFromStepDp(0f), 0.0001f)
        assertEquals(min, VelocityImpactCurve.intensityFromStepDp(1.5f), 0.0001f)
        assertEquals(max, VelocityImpactCurve.intensityFromStepDp(200f), 0.0001f)

        val slow = VelocityImpactCurve.intensityFromStepDp(4f)
        val medium = VelocityImpactCurve.intensityFromStepDp(16f)
        val fast = VelocityImpactCurve.intensityFromStepDp(60f)
        assertTrue(slow > min)
        assertTrue(medium > slow)
        assertTrue(fast > medium)
        assertTrue(fast <= max)

        // Symmetric for negative scroll steps
        assertEquals(medium, VelocityImpactCurve.intensityFromStepDp(-16f), 0.0001f)

        // Velocity dp/s curve
        assertEquals(min, VelocityImpactCurve.intensityFromDpPerSec(50f), 0.0001f)
        assertEquals(max, VelocityImpactCurve.intensityFromDpPerSec(5000f), 0.0001f)
        assertTrue(
            VelocityImpactCurve.intensityFromDpPerSec(1500f) >
                VelocityImpactCurve.intensityFromDpPerSec(400f),
        )
    }
}
