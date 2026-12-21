package ceui.lisa.utils

import ceui.lisa.http.ImageHostManager.Mode
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
class ImageNetworkDefaultsTest {
    @Test
    fun `missing settings default to Cloudflare CDN and ECH`() {
        for (settings in listOf(Settings(), Gson().fromJson("{}", Settings::class.java))) {
            assertEquals(Mode.PIXIV_CF.ordinal, settings.imageHostMode)
            assertTrue(settings.isTryEch)
        }
    }

    @Test
    fun `individual saved choices take precedence over defaults`() {
        val settings = Gson().fromJson("""{"imageHostMode":0,"tryEch":false}""", Settings::class.java)
        assertEquals(Mode.PIXIV.ordinal, settings.imageHostMode)
        assertFalse(settings.isTryEch)
    }
}
