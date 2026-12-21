package ceui.pixiv.imageloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalImageThrottleTest {
    private var now = 10_000L
    private val pending = mutableListOf<Pair<Long, () -> Unit>>()
    private val throttle = OriginalImageThrottle(
        clockMs = { now },
        schedule = { delayMs, action -> pending += delayMs to action },
    )

    @Test
    fun `throttles background originals only while the viewport original is loading`() {
        throttle.update("viewport", viewport = true, loading = true)
        assertFalse(throttle.isThrottled)
        throttle.update("neighbor", viewport = false, loading = true)
        assertTrue(throttle.isThrottled)
        assertFalse(throttle.isThrottledFor("viewport"))
        assertTrue(throttle.isThrottledFor("neighbor"))
        assertEquals(1024, throttle.takeBudget("viewport", 1024))
        assertEquals(1024, throttle.takeBudget("neighbor", 1024))
    }

    @Test
    fun `releases throttle after the viewport original completes`() {
        throttle.update("viewport", true, true)
        throttle.update("neighbor", false, true)
        assertTrue(throttle.isThrottled)
        now += OriginalImageThrottle.MIN_SWITCH_INTERVAL_MS
        throttle.update("viewport", true, false)
        assertFalse(throttle.isThrottled)
    }

    @Test
    fun `switches wait at least the minimum interval`() {
        throttle.update("viewport", true, true)
        throttle.update("neighbor", false, true)
        assertTrue(throttle.isThrottled)
        now += 500
        throttle.update("viewport", true, false)
        assertTrue(throttle.isThrottled)
        assertEquals(1, pending.size)
        assertEquals(1000L, pending.first().first)
        now += 1000
        pending.removeAt(0).second.invoke()
        assertFalse(throttle.isThrottled)
    }
}
