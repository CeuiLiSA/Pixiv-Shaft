package ceui.pixiv.witstudio.haptic

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WitHapticsTest {

    @Before
    fun resetBefore() {
        WitHaptics.configure(
            controls = true,
            gestures = true,
            contentSettled = true,
            outcomes = true,
            scrollEdge = true,
            press = true,
        )
    }

    @After
    fun resetAfter() {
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
    fun `all channels are enabled by default and can be toggled independently`() {
        for (channel in WitHaptics.Channel.values()) {
            assertTrue(WitHaptics.isChannelEnabled(channel))
        }

        WitHaptics.configure(controls = false)
        assertFalse(WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTROLS))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.GESTURES))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTENT_SETTLED))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.OUTCOMES))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.SCROLL_EDGE))

        WitHaptics.configure(scrollEdge = false, outcomes = false)
        assertFalse(WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTROLS))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.GESTURES))
        assertTrue(WitHaptics.isChannelEnabled(WitHaptics.Channel.CONTENT_SETTLED))
        assertFalse(WitHaptics.isChannelEnabled(WitHaptics.Channel.OUTCOMES))
        assertFalse(WitHaptics.isChannelEnabled(WitHaptics.Channel.SCROLL_EDGE))
    }

    @Test
    fun `configure supports disabling and re-enabling all channels together`() {
        WitHaptics.configure(
            controls = false,
            gestures = false,
            contentSettled = false,
            outcomes = false,
            scrollEdge = false,
            press = false,
        )
        for (channel in WitHaptics.Channel.values()) {
            assertFalse(WitHaptics.isChannelEnabled(channel))
        }

        WitHaptics.configure(
            controls = true,
            gestures = true,
            contentSettled = true,
            outcomes = true,
            scrollEdge = true,
            press = true,
        )
        for (channel in WitHaptics.Channel.values()) {
            assertTrue(WitHaptics.isChannelEnabled(channel))
        }
    }
}
