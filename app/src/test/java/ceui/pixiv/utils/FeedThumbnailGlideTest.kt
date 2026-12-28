package ceui.pixiv.utils

import android.app.Application
import ceui.lisa.http.ImageHostManager
import ceui.lisa.utils.GlideUrlChild
import ceui.lisa.utils.Params
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FeedThumbnailGlideTest {

    private lateinit var prevMode: ImageHostManager.Mode
    private lateinit var prevCustomHost: String

    @Before
    fun setUp() {
        prevMode = ImageHostManager.getMode()
        prevCustomHost = ImageHostManager.getCustomHost()
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV)
        ImageHostManager.setCustomHost("")
    }

    @After
    fun tearDown() {
        ImageHostManager.setMode(prevMode)
        ImageHostManager.setCustomHost(prevCustomHost)
    }

    @Test
    fun glideUrlChild_sameUrl_hasStableEqualityAndHashCodeForMemoryCache() {
        val url = "https://i.pximg.net/c/540x540_70/img-master/img/2026/01/01/00/00/00/123456_p0_master1200.jpg"
        val first = GlideUrlChild(url)
        val second = GlideUrlChild(url)

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals(first.cacheKey, second.cacheKey)
        assertTrue(first.headers.containsKey(Params.MAP_KEY_SMALL))
        assertTrue(first.headers.containsKey("x-client-time"))
        assertTrue(first.headers.containsKey("x-client-hash"))
    }

    @Test
    fun glideUrlChild_differentHostMode_usesDistinctCacheKey() {
        val url = "https://i.pximg.net/c/540x540_70/img-master/img/2026/01/01/00/00/00/123456_p0_master1200.jpg"
        val official = GlideUrlChild(url)
        ImageHostManager.setMode(ImageHostManager.Mode.PIXIV_RE)
        val mirror = GlideUrlChild(url)

        assertNotEquals(official, mirror)
        assertNotEquals(official.cacheKey, mirror.cacheKey)
    }

    @Test
    fun boundedCenterOutsideDownsampleStrategy_downscalesToCoverTargetWithoutUpscaling() {
        val strategy = BoundedCenterOutsideDownsampleStrategy(maxEdge = 4096)

        // Larger source downscales to cover requested box (centerOutside = max(reqW/srcW, reqH/srcH))
        val scale = strategy.getScaleFactor(1000, 2000, 500, 500)
        assertEquals(0.5f, scale, 1e-4f)

        // Smaller source is never upscaled on CPU
        val smallScale = strategy.getScaleFactor(300, 400, 600, 800)
        assertEquals(1.0f, smallScale, 1e-4f)
    }

    @Test
    fun boundedCenterOutsideDownsampleStrategy_clampsExtremeLongStripBelowMaxEdge() {
        val strategy = BoundedCenterOutsideDownsampleStrategy(maxEdge = 4096)

        // Extreme tall/wide strip whose centerOutside scale would leave long edge > 4096
        val scale = strategy.getScaleFactor(1000, 12000, 500, 1000)
        val outHeight = 12000 * scale
        assertTrue("Expected outHeight <= 4096, got $outHeight", outHeight <= 4096.5f)
        assertTrue("Expected positive scale, got $scale", scale > 0f)
    }
}
