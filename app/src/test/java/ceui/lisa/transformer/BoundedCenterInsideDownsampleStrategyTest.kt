package ceui.lisa.transformer

import com.bumptech.glide.load.resource.bitmap.DownsampleStrategy
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35])
class BoundedCenterInsideDownsampleStrategyTest {

    private val strategy = BoundedCenterInsideDownsampleStrategy.INSTANCE

    @Test
    fun `wide landscape artwork in tall phone box fits width without blowing up height`() {
        // 5600x2400 (2.33:1) in a 1080px phone column (max edge 8192):
        // Old CENTER_OUTSIDE on 1080x1680 decoded 3920x1680 (25.1 MB); must decode 1080x463 (2.0 MB).
        val scale = strategy.getScaleFactor(5600, 2400, 1080, 8192)
        val outW = (5600 * scale).roundToInt()
        val outH = (2400 * scale).roundToInt()
        assertEquals(1080, outW)
        assertEquals(463, outH)
        assertTrue(outW.toLong() * outH * 4L <= BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_BYTES)
    }

    @Test
    fun `portrait artwork fits column width at full display sharpness`() {
        val scale = strategy.getScaleFactor(2400, 3600, 1080, 8192)
        assertEquals(1080, (2400 * scale).roundToInt())
        assertEquals(1620, (3600 * scale).roundToInt())
    }

    @Test
    fun `tablet portrait capped by viewport height fits inside viewport box`() {
        val scale = strategy.getScaleFactor(2000, 3000, 1400, 1000)
        assertEquals(667, (2000 * scale).roundToInt())
        assertEquals(1000, (3000 * scale).roundToInt())
    }

    @Test
    fun `small image is never upscaled`() {
        val scale = strategy.getScaleFactor(600, 400, 1080, 8192)
        assertEquals(1f, scale, 1e-6f)
    }

    @Test
    fun `panorama fits within 8192 by box height`() {
        val scale = strategy.getScaleFactor(17300, 1750, 8192, 735)
        val outW = (17300 * scale).roundToInt()
        val outH = (1750 * scale).roundToInt()
        assertEquals(7266, outW)
        assertEquals(735, outH)
        assertTrue(outW <= BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_EDGE)
    }

    @Test
    fun `ultra tall vertical strip is capped by max edge and max bytes`() {
        val scale = strategy.getScaleFactor(1500, 20000, 1080, 8192)
        val outW = (1500 * scale).roundToInt()
        val outH = (20000 * scale).roundToInt()
        assertEquals(614, outW)
        assertEquals(8192, outH)
        assertTrue(outH <= BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_EDGE)
        assertTrue(outW.toLong() * outH * 4L <= BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_BYTES)
    }

    @Test
    fun `huge square target still respects 50MB uncompressed byte cap`() {
        val scale = strategy.getScaleFactor(8000, 8000, 8192, 8192)
        val outW = (8000 * scale).roundToInt()
        val outH = (8000 * scale).roundToInt()
        assertTrue(
            "width=$outW height=$outH exceeded byte cap",
            outW.toLong() * outH * 4L <= BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_BYTES + 40_000L,
        )
        assertTrue(outW in 3600..3630)
        assertEquals(outW, outH)
    }

    @Test
    fun `extreme aspect ratio never rounds short dimension down to zero`() {
        val scale = strategy.getScaleFactor(40000, 2, 1080, 8192)
        assertTrue((40000 * scale).roundToInt() >= 1)
        assertTrue((2 * scale).roundToInt() >= 1)
    }

    @Test
    fun `invalid non-positive dimensions safely fall back to unity scale`() {
        assertEquals(1f, strategy.getScaleFactor(0, 100, 1080, 8192), 1e-6f)
        assertEquals(1f, strategy.getScaleFactor(100, -1, 1080, 8192), 1e-6f)
        assertEquals(1f, strategy.getScaleFactor(100, 100, 0, 8192), 1e-6f)
        assertEquals(1f, strategy.getScaleFactor(100, 100, 1080, -1), 1e-6f)
    }

    @Test
    fun `rounding mode uses QUALITY and equality matches config`() {
        assertEquals(
            DownsampleStrategy.SampleSizeRounding.QUALITY,
            strategy.getSampleSizeRounding(5600, 2400, 1080, 8192),
        )
        val same = BoundedCenterInsideDownsampleStrategy(
            BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_EDGE,
            BoundedCenterInsideDownsampleStrategy.DEFAULT_MAX_BYTES,
        )
        val different = BoundedCenterInsideDownsampleStrategy(4096, 16L * 1024L * 1024L)
        assertEquals(strategy, same)
        assertEquals(strategy.hashCode(), same.hashCode())
        assertNotEquals(strategy, different)
    }
}
